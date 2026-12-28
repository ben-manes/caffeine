# HotSpot investigations

Pick a question from the operation under review. The limits and results below are from the JDK 28
sources and from runs on 28 and 29 early access. When a conclusion depends on one, read the sources
at the tag of the measured build. The sibling audit's script fetches them into the workspace:

```bash
w=<workspace>; tag=jdk-28+28
.claude/skills/audit-jdk-seam/fetch-openjdk.sh "$w" "$tag"
git -C "$w/openjdk" sparse-checkout add src/hotspot/share/{opto,ci,compiler,runtime}
git -C "$w/openjdk" checkout --quiet "$tag"
```

## Read why a call was refused

`-XX:+UnlockDiagnosticVMOptions -XX:CompileCommand=PrintInlining,<method>` prints the inlining tree
of a compiled method. Name the root of the compilation, such as a JMH stub or a lambda, and not a
method that was inlined into it. The global `-XX:+PrintInlining` prints every tree of C1 and C2.
JFR's `jdk.CompilerInlining` leaves out the calls refused as `virtual call`.

| Message | Cause | Limit |
|---|---|---|
| `hot method too big` | `FreqInlineSize`, at a site that runs in a quarter of its method's calls or more | 325 bytecodes |
| `too big` | `MaxInlineSize`, at a colder site | 35 bytecodes |
| `already compiled into a big method`, or a `medium method` at a colder site | `InlineSmallCode`, on the callee's own C2 code | 2,500 bytes, or 625 |
| `low call site frequency` | `MinInlineFrequencyRatio`, at a site that runs in under 0.85% of its method's calls. An immature profile counts as none ([JDK-8325681][immature]) | 6 bytecodes |
| `virtual call` | `TypeProfileWidth` and `TypeProfileMajorReceiverPercent` | 2 types, or 1 with 90% |
| `size > DesiredMethodLimit`, `NodeCountInliningCutoff`, `inlining too deep` | The root's budget | 8,000 bytecodes, 18,000 nodes, 15 levels |
| `never executed`, `call site not reached` | The profile never saw the call | |
| `callee is too large`, `no static binding` | C1, not C2 | |

C2 inlines a whole method or none of it. A large method whose first test usually returns costs its
callers a call for nothing, so test the guard in the caller or split the body from it. Compare the
whole tree before and after, since an added inlinee can spend the budget of another. Force a
decision with the `inline` or `dontinline` command to diagnose a cause. Confirm with ordinary
compiler settings.

The limit follows the profile at compilation. From JDK 18, if fewer than a quarter of
`getIfPresent` calls hit, `afterRead` (67 bytecodes) can exceed the cold limit. A rising hit rate
alone need not trigger recompilation. Through JDK 17 a site can qualify as hot once it has run
`InlineFrequencyCount` (100) times, whatever its share.

A 37-byte method can be refused for its compiled size, which depends on whether it or its caller was
compiled first. HotSpot's sources call this rule non-commutative (`trainingData.hpp`). Expect forks
to disagree, and report the shapes with their frequencies. An edit that shrinks a method can change
how every caller compiles, and a timing then prices that instead of the edit.

## Read what a compiled body still does

`-XX:CompileCommand=print,<method>` dumps the code of a root. Add `-XX:+DebugNonSafepoints` to label
each run of instructions with its bytecode and inline chain. Without it only calls, traps and
implicit null checks are labelled. [survivors.py](survivors.py) lists calls, allocations and
selected atomic and ordered instructions. It recognizes raw instruction words only on AArch64.
Follow each listed call into the callee's own body. `-XX:+PrintOptoAssembly` prints only empty
headers in a product build.

For plain loads and branches, read the instructions. `build-hsdis.sh <java home> <directory> <tag>`
builds HotSpot's disassembler plugin from the measured OpenJDK tag against a local LLVM and checks
it on that JDK. Set `DYLD_LIBRARY_PATH` to the directory (`LD_LIBRARY_PATH` on Linux) and run
`java` directly, since macOS drops the variable in `/bin/sh` and `./gradlew`.

A label can cover its neighbors, so a missing one does not prove that a load is gone. For an
allocation or a monitor, `-XX:+LogCompilation -XX:LogFile=<file>` records the removal as
`<eliminate_allocation>` or `<eliminate_lock>` with the inline chain.

An emitted trap is a potential exit. `-Xlog:deoptimization=debug` prints each `UNCOMMON TRAP` that
fired, with its method, bytecode index, reason and action. A method can be recompiled without one. A
`%` in the `-XX:+PrintCompilation` output marks on-stack replacement, which enters at a loop and is
not the body that later calls use.

The benchmark task forks the JVM at `JDK_CI`, a JDK home, if it is set. `-PjvmArgs` splits on commas
even inside quotes and adds `-Xmx4g`, so put the flags in an argument file, one to a line, and pass
`-PjvmArgs=@<file>`, or `-jvmArgsAppend @<file>` to JMH itself. Use `-XX:CompileCommand` in that
file, since JMH supplies its own `-XX:CompileCommandFile`, and quote a line that contains `#`, which
otherwise starts a comment. Check the JVM and its arguments in the result's JSON, and keep these
runs apart from the timed ones.

## Choose a falsifiable mechanism

### Profiles

C2 compiles a branch that the profile never saw taken as a trap ([uncommon traps][traps]). The work
behind it is absent from the code, and the test in front of it stays. JMH gives each benchmark its
own JVM, so the profile holds one configuration and one outcome, which an application seldom has.
In one study a 1.10x gain became a 0.91x loss after `@Setup` had run the other paths
([SAC 2026][misleading]). Three controls restore what a benchmark hid:

- Take every outcome while warming up, then measure the common one alone. One miss per 100,000 calls
  was enough to expose the async adapter allocation. Populate an arm that must never have missed
  with `put`, since a loading `get` trains the miss.
- Run the unchanged benchmark with `-XX:PerMethodTrapLimit=0` (JDK 23+) to compile every branch. Use
  its bytes and its calls. Its time means nothing, since C2 drops its other speculation too.
- Warm up on a cache that fills from empty, then measure hits. Use the workload's key distribution.
  In the first 5,000 reads, uniform requests for 65,536 keys hit about 4% of the time, while Zipf
  requests (0.99) for a million keys hit about 40%. The sweep deliberately trains on a quarter-full
  cache. For confirmation match the measured cache's maximum, population and executor. A size-only
  cache starts recording reads once it reaches half its maximum. With a direct executor, maintenance
  on the caller can trigger a trap in a loading read and a new compilation on hits.

Look keys up with an equal instance and not the stored one, since the map tests identity first and
`equals` then never runs. `ConcurrentHashMap.get` arrives with a profile from JVM startup. Its
`equals` can stay a virtual call when the read is compiled on its own, and folds when the read
inlines into a loop over keys of one final type.

### Dispatch

A receiver profile belongs to the bytecode and not to the caller, so each cache configuration in an
application changes the code of the others. C2 inlines two types, or one with 90% of the calls, so
two alternating types show no virtual call. Use at least three configurations through the same call
before measuring, none with 90% of the calls. Loading another subclass can also invalidate a class
hierarchy assumption before that type reaches the site. Verify the generated cache and node classes
for each configuration. See [Shipilev on megamorphic calls][megamorphic].

### Escape analysis, scalar replacement and locks

Check the state captured by a callback as well as the callback itself. A one-element array
that carries a result out of a map computation can survive along with the lambda that
captures it. Try collecting multiple results in one typed object, or keep the result on the
function that produces it. Compare allocated bytes on an actual miss, a hit, and a race
where the preliminary lookup misses but the map never invokes the function. Preserve which
thread owns completion and which work must happen inside the atomic operation.

C2's analysis is flow-insensitive ([status][sra]). An object that one compiled path publishes to a
map, an executor or a call that was not inlined is allocated on all of them. Build an adapter,
context or future on the path that needs it. An identity hash and a loop-carried reference also keep
an object. From JDK 22 a merge of two local allocations does not, if the merged reference is only
read, compared or kept for deoptimization (`ReduceAllocationMerges`). Preserve real synchronization
and the identity of futures exposed to callers.

### Loads and barriers

C2 can reload even a final field after an acquire or a call. Trace the base register of an
array or lock across the loop, the callback and the unlock. Try keeping the stable reference
in a local. Check for a spill and reload, or a longer live range that costs another register.
Keep the individual slot and counter accesses and their memory orders intact.

In the paths studied, C2 kept separate volatile, acquire and opaque observations of a field.
It can remove a load and its fence if nothing uses the value. A test is a use while
its other side is a trap, so a check that always goes one way keeps every load under it, even where
the configuration gives it nothing to guard. This held on JDK 21 to 29 (AArch64).

Distinguish a GC reference-store barrier from a Java publication barrier. Hold the collector, object
layout and architecture fixed while isolating one. A redundant-looking readiness probe can observe a
completion between two reads. Never reuse a snapshot across those observations without proving it
safe.

### Loops and intrinsics

Start with the work for one element, even in a method that has already been unrolled. Follow
the actual compiled caller. An inlined lookup can repeat that work for both candidate and victim.

- Trace each array index to its range check and trap. Prove the range on paper, then check
  whether C2 knows it too. For a power-of-two array, try masking the final index by the
  array's length minus one. A mask on an intermediate value or a constant of the same value
  may leave the checks in place. First prove that the mask preserves every legal index and
  cannot hide an invalid input. Check the cost of the added dependency on the length.
- For parallel arrays, check whether a fixed bound is visible through a static final array's
  length. Keep time arithmetic wide until only low bits select a bucket. Compare the loop
  with explicit unrolling in the real caller, including its compiled size and warmup.
- Check branches with predictable and interleaved outcomes in separate JVMs. In a saturating
  counter, try computing a zero or one delta. Follow its use through the caller's accounting.
  A conditional store or a branch on the combined result can keep the original control flow.
  Look for conditional selects or sets in the compiled code. Price stores of unchanged values
  on saturated inputs, and verify partial saturation and the exact aging boundary.

In a sketch reset, buffer drain or bulk copy, separate predicates and scalar tails from the
main loop. Check for range checks, invariant motion, unrolling, vector packs and reductions.
Vary lengths around the suspected transition and test aliasing and alignment independently.
For an intrinsic, verify selection, platform lowering and any fallback. Then check how often
the public workload reaches it. A faster reset may have negligible amortized impact.
See [Emanuel Peter on HotSpot vectorization][simd].

### Startup

For short-lived caches or a slow ramp to steady state, inspect interpreter and C1 time,
compilation queues, code-cache occupancy and transitions to C2. Price startup separately.
An inlining win in a warmed loop can increase compilation cost and native code size.

Read the C1 decision in an ordinary tiered run first. Check the compilation level and
distinguish an on-stack replacement from the entry used by later calls. A run capped at
`-XX:TieredStopAtLevel=1` or `3` can change the decision itself. On JDK 25, 27 and 29 EA
(AArch64), [HotSpot's tier settings][c1-tiers] gave `C1InlineStackLimit` 5 in the ordinary VM
and 10 in both capped VMs. Check `-XX:+PrintFlagsFinal` in each fork. For a diagnostic
comparison, repeat with the original stack limit and keep the capped timings separate.

For `callee uses too much stack`, read the callee's `Code` attribute with `javap -v -p`.
The [C1 inliner][c1-inliner] checks `max_stack + max_locals - parameter_slots` for a
nonrecursive call. Include the receiver and count a `long` or `double` as two parameter
slots. A helper can fit the bytecode budget and still fail this check. Measure the first
fixed number of operations in fresh JVMs before attributing a startup gain to the edit.

From JDK 28 an AOT cache holds C2 code ([JEP 544][aot]), where a static final is a load. Each
`VarHandle` accessor of a node is then a call (`linkToStatic`, `member_name not constant`) until JIT
code replaces it. `JDK_AOT_VM_OPTIONS` passes the print options to the step that compiles it.

## Challenge the measurement

Consume the result as the real caller does. C2 treats every object passed to JMH's compiler
blackhole as escaping, where production may use only a field. Check for folded constants, eliminated
loads, hoisted work, artificial loops and accidental profile sharing between variants. The JMH
[loop][jmh-loops] and [forking][forking] examples give compact counterexamples.

Verify actual hits, misses, loader invocations, drained records and outstanding completions
as applicable. An initially absent key can become a permanent hit after warmup. Separate
submission from completion.

The [JMH GC profiler][gc] reads a VM-wide counter and divides by all operations, so background work
and miss-only allocations move a mixed B/op. `getThreadAllocatedBytes` in
`com.sun.management.ThreadMXBean` counts the measured thread alone. Compare bytes within one JDK,
since compact object headers are the default from 27.

Retired instructions can resolve a change that a busy host hides. Take the slope between two
operation counts under `/usr/bin/time -l` on macOS, or use JMH's `perfnorm` on Linux. Its `perfasm`,
also for Linux, joins samples to the labelled code and needs the hsdis plugin. On macOS the
optional [profiler step](SKILL.md#where-the-time-goes) can help locate hot instructions.

When two edits affect one compiled path, compare the baseline, each edit alone and both
together in balanced order. Inspect any reversal on neighboring configurations. A helper
shared by bounded and unbounded caches needs both controls.

## Reading

Each entry answers a question that the sources do not. Follow one when a lead turns on it.

- How C2 is built, and why a trap or a class check stands where the source has a branch or a call:
  Paleczny, Vick and Click, [The Java HotSpot Server Compiler][server], JVM 2001.
- Which types C2 can observe or speculate on for a call such as `key.equals`: John Rose's
  [case study][equals] of `Objects.equals`.
- Why one escaping path costs every path, and what an analysis that follows control flow would do:
  Stadler, Würthinger and Mössenböck, [Partial Escape Analysis and Scalar Replacement for
  Java][pea], CGO 2014, which Graal does. C2 implements the older analysis of Choi and others,
  OOPSLA 1999.
- Whether a benchmark reaches a steady state at all: Barrett and others, [Virtual Machine Warmup
  Blows Hot and Cold][warmup], OOPSLA 2017. At most 43.5% of their pairs of VM and benchmark did so
  consistently.
- How an unrelated change of layout passes for a speedup: Mytkowicz and others, [Producing Wrong
  Data Without Doing Anything Obviously Wrong][wrong], ASPLOS 2009.
- What C2 may change next: higher inlining limits ([JDK-8356389][limits]), inlining more than two
  receivers ([JDK-8390936][poly]) and a profile for each inlined copy ([JDK-8015416][split]). Each
  would retire a class of finding here, so check its status before proposing a source change.
- How the tiers, flags and logs fit together: Scott Oaks, *Java Performance* (2nd edition),
  chapter 4. What decides the time to a steady state: Monica Beckwith, *JVM Performance
  Engineering*, chapter 8.

WebFetch returns the raw bytes of a PDF, so fetch one with `curl` and convert it with `pdftotext`.
Search the bug tracker for a mechanism with `.claude/skills/audit-jdk-seam/jbs.py '<JQL>'`, since
the site refuses WebFetch. The compiler's issues are under
`component = hotspot AND Subcomponent = compiler`.

[immature]: https://bugs.openjdk.org/browse/JDK-8325681
[c1-tiers]: https://github.com/openjdk/jdk/blob/jdk-27%2B35/src/hotspot/share/compiler/compilerDefinitions.cpp#L341-L347
[c1-inliner]: https://github.com/openjdk/jdk/blob/jdk-27%2B35/src/hotspot/share/c1/c1_GraphBuilder.cpp#L3639-L3649
[server]: https://www.usenix.org/legacy/events/jvm01/full_papers/paleczny/paleczny.pdf
[equals]: https://cr.openjdk.org/~jrose/jvm/equals-profile.html
[pea]: https://ssw.jku.at/Research/Papers/Stadler14/Stadler2014-CGO-PEA.pdf
[warmup]: https://arxiv.org/abs/1602.00602
[wrong]: https://sape.inf.usi.ch/publications/asplos09
[limits]: https://bugs.openjdk.org/browse/JDK-8356389
[poly]: https://bugs.openjdk.org/browse/JDK-8390936
[split]: https://bugs.openjdk.org/browse/JDK-8015416
[traps]: https://shipilev.net/jvm/anatomy-quarks/29-uncommon-traps/
[misleading]: https://arxiv.org/html/2605.23570v1
[megamorphic]: https://shipilev.net/jvm/anatomy-quarks/16-megamorphic-virtual-calls/
[sra]: https://cr.openjdk.org/~cslucas/escape-analysis/EscapeAnalysis.html
[simd]: https://eme64.github.io/blog/2026/03/19/Hotspot-JVM-Vectorization.html
[aot]: https://openjdk.org/jeps/544
[jmh-loops]: https://github.com/openjdk/jmh/blob/master/jmh-samples/src/main/java/org/openjdk/jmh/samples/JMHSample_11_Loops.java
[forking]: https://github.com/openjdk/jmh/blob/master/jmh-samples/src/main/java/org/openjdk/jmh/samples/JMHSample_12_Forking.java
[gc]: https://github.com/openjdk/jmh/blob/1.37/jmh-core/src/main/java/org/openjdk/jmh/profile/GCProfiler.java
