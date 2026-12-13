---
name: sim-compare
description: Run cache policy hit rate comparison across multiple cache sizes with charts
argument-hint: "<trace-file> [policies...] [sizes...]"
context: fork
disable-model-invocation: true
allowed-tools: Read, Grep, Glob, Bash
---

Compare cache policies on the given trace across several cache sizes, with charts.

## Input

Trace file: $ARGUMENTS

If no policies or sizes are specified, choose them from the trace as described below.

## Choosing the comparison

- **Trace format.** Inspect the first decompressed records and select the matching reader
  from `simulator/src/main/resources/reference.conf`. Paths use `format:path` (for example
  `lirs:trace.gz`). Verify a single-size replay processes events before starting the sweep.
  A mismatched reader can silently return zero events.
- **Policies.** Names are `category.PolicyName`, and config categories use hyphens
  (`two-queue`, `greedy-dual`). Some policies, such as `linked.Lru`, run once per admission
  filter. `product.Caffeine` runs once per size. For key-only traces include at least
  - `product.Caffeine` (the production implementation)
  - `opt.Clairvoyant` (theoretical optimal, upper bound)
  - `opt.Unbounded` (infinite cache, ceiling)
  - `linked.Lru` (baseline)
  - `sketch.WindowTinyLfu` (research W-TinyLFU)
  - `sketch.HillClimberWindowTinyLfu` (adaptive variant)

  On weighted traces omit `opt.Clairvoyant` and `sketch.HillClimberWindowTinyLfu`.
  The simulator silently skips any policy without weight support. Check the rows before
  comparing results.

  Add competitors that fit the trace: `linked.S4Lru` and `adaptive.Arc` for recency-heavy,
  `linked.Lfu` and `irr.Lirs` for frequency-heavy, `two-queue.TwoQueue` and
  `two-queue.S3Fifo` for scan resistance, `greedy-dual.Gdsf` and `greedy-dual.Camp` for
  size-aware traces.
- **Sizes.** Five to eight sizes in a geometric progression that starts small and ends near
  the working set (for example `100,500,1_000,2_500,5_000,10_000,25_000`), over a narrower
  range when the trace has few distinct keys. Use weight units for a weighted trace.

## Running it

```bash
./gradlew simulator:simulate -q \
  --maximumSize=100,500,1000,2500,5000,10000 \
  --metric="Hit Rate" \
  --title="Description" \
  --theme=light \
  --outputDir=build/reports/sim
```

Set the trace and policies with system properties appended to the command:

```bash
-Dcaffeine.simulator.files.paths.0="format:path/to/trace"
-Dcaffeine.simulator.policies.0=product.Caffeine
-Dcaffeine.simulator.policies.1=opt.Clairvoyant
# ... etc
```

For a single size, use `./gradlew simulator:run -q` with
`-Dcaffeine.simulator.maximum-size=N` instead.

The task writes a CSV per cache size, a combined CSV (policies as rows, sizes as columns) and
a PNG line chart of the metric against cache size, all in the output directory.

## What to report

- A summary table of hit rates at each cache size, and the path to the chart.
- Summarize the crossover points and where Caffeine loses in two or three sentences.
  Report the gap to `opt.Clairvoyant` when it ran.
- For each notable result, why one policy beats another and which trace characteristic drives
  it (frequency bias, recency bias, scans, shifts over time). Cite the paper where one
  applies, such as TinyLFU for admission behavior or the adaptive paper for the hill climber;
  `.claude/docs/research-foundations.md` maps the papers to code.
