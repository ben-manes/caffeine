---
name: audit-jit
description: Find avoidable work that survives HotSpot compilation on Caffeine hot paths. Compare runtime code, allocation and performance across JDKs and workload profiles.
argument-hint: "[operation or module, JDK builds, workload, budget]"
context: fork
agent: auditor
disable-model-invocation: true
---

Audit the code HotSpot actually executes. Start from a public operation. Name the transformation,
the fact it requires, the obstacle in the current code and a result that would disprove the idea.

The model case is `BoundedLocalCache.refreshIfNeeded`. Correctness fixes grew it from 227 bytecodes
in 3.3.1 to 372, past the 325 that C2 inlines at a hot call, so every hit paid for a call even with
refresh disabled. Nothing in the source looked wrong, and a limit in the compiler decided the cost.
The same search found an adapter built ahead of the lookup, which an all-hit benchmark hid, and a
readiness check whose answer only an expiring cache uses. All three are repaired, so look for the
same shapes elsewhere.

Use the [HotSpot guide](hotspot.md) to read what the screens print and to choose controls. Leave
contention, layout and algorithm costs that need no compiler evidence to `/audit-performance`. Use
the [measurement protocol](../optimize-cache/references/measurement.md) for confirming a change.

Focus requested: `$ARGUMENTS`. Default to the Java cache core, including generated types, sync
and async views. Keep the [auditor's phases](../../agents/auditor.md), independent challenges and
[report-only workflow](../../docs/audit-output.md). The report is `audit-jit.md` unless assigned
otherwise. Record scope, source identity and checkpoints before analysis. In place of
interleavings, Phase 0's plan names for each operation the work most likely to survive and the
diagnostic that would show it.

For this run the auditor's [Evidence Boundaries](../../agents/auditor.md#evidence-boundaries) also
admit the OpenJDK sources and builds, the pages that the guide links, the measurement protocol, the
helpers below and this run's own dumps. Answer a question about the compiler from its sources
rather than escalating it.

Each Bash call starts a new shell at the repository root. Set the variables and change the directory
in the call that uses them. In zsh, quote a `CompileCommand` pattern that contains `*`, and write
`"${tag}:src/..."` in `git show`, since `$tag:s` is a modifier. Send a diagnostic to a file and
search it, since a few seconds of a loop print hundreds of kilobytes.

## Trace compiled paths in Phase 1

Use the newest available HotSpot feature build for the target platform, including early access.
Honor requested versions. Check [OpenJDK builds](https://jdk.java.net/) with `curl` at run time,
since WebFetch is refused there, and verify downloads against the published checksums in the private
workspace. Record the VM build, architecture, compiler, GC, heap, headers and flags, with
`-XX:+UnlockDiagnosticVMOptions` ahead of `-XX:+PrintFlagsFinal`, which omits the diagnostic ones
before JDK 26. Confirm a promising lead on the newest release and LTS as well, such as one under
`~/.gradle/jdks`. If a requested VM is unavailable, record the gap and identify the fallback. Keep
JVM results separate.

Build the library in the private tree with `./gradlew :caffeine:jar`. Reuse the jar and the compiled
helpers when comparing VMs. Give each build and VM its own output directory (`w`) in the workspace
so the sweeps and dumps survive the comparison. The three screens below need no timing runs.

### What grew since the last release

```bash
jdk=<java home>; jar=<private tree>/caffeine/build/libs/caffeine-<version>.jar; w=<workspace>
v=$(git describe --tags --match 'v*' --abbrev=0 | tr -d v)
url=https://repo1.maven.org/maven2/com/github/ben-manes/caffeine/caffeine
curl -fsSL -o "$w/release.jar" "$url/$v/caffeine-$v.jar"
"$jdk/bin/java" .claude/skills/audit-jit/MethodInventory.java "$jar" "$w/release.jar"
```

[MethodInventory](MethodInventory.java) needs JDK 24+ to read class files. It lists methods that
grew past 325 or 35 bytecodes, C2's usual limits at a hot and at a cold call. Check the measured
VM's `FreqInlineSize` and `MaxInlineSize`. With one jar it lists those over 325, which shows what
the last release already had. It covers the maintenance, miss and bulk paths that the sweep leaves
out. Read the commits that grew a hot one, since a correctness fix seldom measures it:
`git log -s --oneline -L<first>,<last>:<file> v<version>..HEAD` lists those that touched its lines.

### What an operation allocates and calls

```bash
jdk=<java home>; jar=<as above>; w=<workspace>; mkdir -p "$w/probe"
"$jdk/bin/javac" --release 11 -cp "$jar" -d "$w/probe" .claude/skills/audit-jit/HitProbe.java
"$jdk/bin/java" -cp "$jar:$w/probe" HitProbe > "$w/sweep.tsv"
```

[HitProbe](HitProbe.java) runs each operation on resident entries in each cache configuration. It
prints the bytes that a call allocates under five profiles and the calls that C2 refused to inline.
A full sweep takes several minutes, so run it in the background. Two patterns narrow it, as in
`HitProbe '^(async.*|control|put)$' '^size$'`. Keep `control` and `put` on `size` as checks.
The control builds an adapter that only a miss publishes. Expect an increase from `hit` to
`miss`, typically 0 to 16 bytes with default object alignment. A question mark means the probe
found no matching C2 calls. Check the inlining log before drawing a conclusion.

The sweep forks a fresh JVM per cell with a 256 MiB heap and `-Xbatch`. Flags passed to the parent
do not carry over. To vary them, run `HitProbe cell <operation> <configuration> <profile>` directly
with the desired flags. The `trap` profile needs `-XX:PerMethodTrapLimit=0` (JDK 23+).

Look for these leads.

- Bytes under `miss` or `trap` and none under `hit`. An object is built ahead of the branch that
  needs it, and an all-hit benchmark hides it.
- Bytes that a sibling operation avoids.
- A refused call to a method whose first test usually returns, or that serves a disabled feature.
- A call refused under `fill` and inlined under `hit`. C2 can give the hit path the cold limit
  while the cache fills (JDK 18+). Inspect the profile at compilation and check whether a later
  compilation replaced that body. The hit rate over the first 5,000 reads is a rough proxy.
  Report the workload that triggers the refusal along with its cost.
- A site under `refused cold (hit)` that the operation reaches on a resident entry. A method that
  mostly inserted while it was profiled keeps the cold limit on its update path, as `put` does. Its
  body holds the other paths too, so the column names the caller and bytecode index. Check in the
  source that a hit gets there.
- Calls that turn virtual under `types`, the profile of an application with several caches.

A write runs maintenance on the calling thread, so its calls under both `hit` columns can belong to
a drain. Under `types` a `map.*` row counts the probe's own `Map` call and nothing past it.

### What a compiled body still loads

The sweep does not see loads. For every operation in scope, print what its compiled loop does with a
feature off and with it on. Print the methods that the sweep lists as refused for the operation too,
since the work continues there:

```bash
jdk=<java home>; jar=<as above>; w=<workspace>; mkdir -p "$w/bodies"
callee=BoundedLocalCache::put
for op in async.map.putIfAbsent async.put map.putIfAbsent; do
  for config in size access; do
    out="$w/bodies/$op-$config"
    "$jdk/bin/java" -Xbatch -XX:+UnlockDiagnosticVMOptions -XX:+DebugNonSafepoints \
      '-XX:CompileCommand=print,HitProbe::loop' \
      "-XX:CompileCommand=print,com.github.benmanes.caffeine.cache.$callee" \
      -cp "$jar:$w/probe" HitProbe cell "$op" "$config" hit > "$out.dump"
    .claude/skills/audit-jit/survivors.py "$out.dump" > "$out.txt"
  done
  echo "== $op"; grep -Fxf "$w/bodies/$op"-{size,access}.txt
done
```

[survivors.py](survivors.py) lists calls, allocations and selected atomic and ordered accesses in
the last C2 body with their inline chains. Raw instruction decoding covers AArch64 only. Pass the
target architecture as a second argument for a dump from another platform. The `grep` comparison
keeps the lines that both listings share. For each shared load or allocation, check whether the
`size` configuration uses the result. If only the enabled feature needs it, look for a missing
guard. Then check each sibling operation for the same work without that guard.

### What happens inside maintenance

The allocation and inlining screens miss range checks and branches inside inlined methods.
For size-bounded caches, follow a hit through the read buffer and an insertion through admission.
Use [PolicyProbe](PolicyProbe.java) to inspect each relevant profile in a fresh JVM. Include
`timer` when variable expiration is in scope.

```bash
jdk=<java home>; jar=<as above>; w=<workspace>; mkdir -p "$w/policy"
pkg=com.github.benmanes.caffeine.cache
"$jdk/bin/javac" --release 11 -cp "$jar" -d "$w/policy" .claude/skills/audit-jit/PolicyProbe.java
for profile in hot mixed scan timer; do
  "$jdk/bin/java" -XX:+UnlockDiagnosticVMOptions -XX:+DebugNonSafepoints \
    "-XX:CompileCommand=print,$pkg.*::*" -cp "$jar:$w/policy" \
    "$pkg.PolicyProbe" "$profile" > "$w/policy/$profile.dump" || exit 1
done
```

- Compare `hot` (32 keys) with `mixed` (half from those keys, half from the full cache).
  Both should drain hits. The sketch count should settle in the first and keep advancing and
  aging in the second. A short repeating trace can saturate all its counters during warmup.
- `scan` inserts fresh keys into a full cache. `timer` adds deadlines across the wheel levels
  with a fixed ticker. It exercises bucket selection and unlinking. To study cascades or
  due-bucket scans, advance the ticker across the relevant boundaries.
- Inspect the [inner loops and their callers](hotspot.md#loops-and-intrinsics) in the dumps.
  Keep the counters on stderr separate from the disassembly on stdout. Record a surviving
  check, branch or reload and how often the caller reaches it, or the evidence that it
  disappeared. The probe uses a direct executor for visibility. Repeat credible leads with
  ordinary scheduling and measure how much policy work ran per request.

### Where the time goes

Optionally sample a loop with [Instructive](https://github.com/richardstartin/instructive)
to rank the leads. On macOS use JDK 25 or later for the required
[metadata](https://github.com/richardstartin/instructive/tree/v0.1.7#status-and-limitations).
Skip this step if method tracking or compile ids are unavailable. Use hsdis outside AArch64.

```bash
jdk=<java home>; jar=<as above>; w=<workspace>
mkdir -p "$w/cost" || exit 1
url=https://repo1.maven.org/maven2/io/github/richardstartin/instructive-agent
sha=58bef8abf767a1de2c668962a3b144ccade1824fc71b0f44d96c6e4f1ffb6b4a
tmp=$(mktemp "$w/instructive.XXXXXX") || exit 1
curl -fsSL -o "$tmp" "$url/0.1.7/instructive-agent-0.1.7.jar" || exit 1
echo "$sha  $tmp" | shasum -a 256 -c - || exit 1
agent="$w/instructive.jar"
mv "$tmp" "$agent" || exit 1
"$jdk/bin/javac" -cp "$agent" -d "$w/probe" .claude/skills/audit-jit/Samples.java || exit 1
out="$w/cost/getIfPresent-size"
"$jdk/bin/java" -XX:+UnlockDiagnosticVMOptions -XX:+DebugNonSafepoints \
  '-XX:CompileCommand=print,HitProbe::*' \
  '-XX:CompileCommand=print,com.github.benmanes.caffeine.cache.*::*' \
  --enable-native-access=ALL-UNNAMED -javaagent:"$agent" \
  -cp "$jar:$w/probe:$agent" \
  Samples "$out.tsv" 2 HitProbe cell getIfPresent size hit 10 > "$out.dump" || exit 1
.claude/skills/audit-jit/survivors.py "$out.dump" --samples "$out.tsv"
```

[Samples](Samples.java) starts sampling after two seconds and stops when the main class returns.
The last argument extends the `HitProbe` loop by ten seconds. The delay alone cannot establish
that C2 finished. Check which compilations ran during the window.

- Compare the CPU sample count and compiled fraction with the number of instruction samples
  exported and how many matched printed C2 instructions in the same JVM. Percentages use all
  exported samples, including those without a printed C2 body. The listing shows compilations
  and source lines with at least 1%. Inlined lines overlap. Inspect the code before attributing
  `unlabelled` samples to a particular mechanism.
- The macOS CPU timer covers the process. Threads may be sampled unevenly. `HitProbe` runs
  maintenance on the calling thread, which changes the workload. A small share under sparse
  coverage leaves a lead open. Measure any savings separately without the profiler.

### Cover the rest

- Cover what the sweep leaves out for the operations in scope: misses, inserts, bulk and iteration
  operations, contention and maintenance. Track operation, configuration and profile in the coverage
  table.
- Map callers through interface defaults, generated overrides, lambdas and callbacks. Check the
  origin of the loaded classes with `-Xlog:class+load`, especially for generated cache and node
  subclasses. Without lifecycle evidence, limit the claim to the body inspected.
- Include a realistic control for each mechanism. For bounded reads distinguish a cache that has
  never initialized its sketch from one with active maintenance. Measure accepted policy
  records per request and process CPU when buffers can saturate. A direct executor can isolate
  bookkeeping, but changes scheduling and callback context.

## Adjudicate the mechanism in Phase 1.5

Apply [prior performance rulings](../../docs/ruled-out.md#performance) and module rules after
recording observations. Recheck compiler-dependent premises on the selected VM. Distinguish
an operation that has disappeared from one that still executes but has no measurable cost.
Record what would falsify each remaining claim.

## Challenge the explanation in Phase 3

Ask the evaluator which other change to the compiled caller could explain the result, which
control separates the explanations, and whether the benchmark actually executed the path.
Keep the independent source pass blind to these conclusions. Return material new measurements
to the evaluator under the auditor's follow-up procedure.

## Measure one change at a time in Phase 3.5

Time on a quiet host, directly or through the [runner](../../docs/audit-rounds.md), one witness at a
time. Keep sweeps, builds, tests and diagnostics out of timing intervals. Witness owners run any
repeats requested by the report-only evaluator.

Price a refused call before writing a patch. Run the unchanged jar with the smallest limit that
admits the callee. For bytecode size use `-XX:FreqInlineSize` at a hot call or `-XX:MaxInlineSize`
at a cold one. For `low call site frequency` use the diagnostic `-XX:MinInlineFrequencyRatio=0`.
For compiled size use `-XX:InlineSmallCode`. A `big method` needs its compiled instruction size in
bytes, a `medium method` four times that size because the cold limit is `InlineSmallCode / 4`.

A raised limit admits every method up to it, in the JDK too. Compare the arm's inlining tree
with the baseline's before believing the timing. Raising a limit or forcing a method inline can
move a refusal to its callees or to a caller that is now `already compiled into a big method`.
The arm can then match the baseline for the wrong reason. Price a `fill` lead only in an arm
that refuses no more than `hit` does.

Keep the baseline and candidate identical apart from the proposed edit. Compare the
`survivors.py` listings and the instructions for the proposed mechanism. Identical listings
can hide changes to ordinary loads, range checks and conditional branches. Inspect differences
outside the edited site for changes in inlining that the timing would also price. Verify the
actual JMH fork VM and configuration in every result. Alternate baseline and candidate order across
fresh fork pairs. With one fork per invocation, each pair requires two invocations. Keep diagnostic
and timing results distinct. Use the linked measurement protocol for fresh confirmation and report
uncertainty over pairs. For throughput and average time those pairs replace the auditor's percentile
rule, which still applies to latency. Treat short runs as exploratory. Separate methods and
workloads. Recheck the combined diff before claiming combined savings. Prioritize the newest VM and
report reversals on other builds.

Check that a guard preserves the observation and its order, including time samples, volatile
reads, future readiness, loader invocation, statistics, null validation and lock boundaries.
Exercise the affected public APIs and the path that still needs the work. Attach focused test
results and reviewable patches in the run workspace. Avoid tests that assert a JIT decision.

## Report in Phase 4

Use the auditor's output contract and category `performance`. If no contract was violated,
say so. Rate severity by demonstrated cost in the affected configuration. Distinguish the
baseline cost, the measured change and any prediction. For each site include the source
and generated receiver, workload, exact JDK, compiled caller evidence, effect and controls,
correctness argument and limits. Separate measured savings, mechanisms with unresolved cost
and rejected leads. If no finding survives, show that the sweep's `control` row allocated and that
its bounded `put` rows list `BoundedLocalCache::put` as refused, and `hasExpired` as refused cold.
Then revisit the highest-risk untested profile before closing coverage.
