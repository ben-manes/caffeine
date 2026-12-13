---
name: sim-analyze
description: Analyze a cache trace file to understand its characteristics and recommend policies
argument-hint: "<trace-file>"
context: fork
disable-model-invocation: true
allowed-tools: Read, Grep, Glob, Bash
---

Characterize the given cache trace's access pattern and recommend which cache policies
to compare on it.

## Input

Trace file: $ARGUMENTS

## What to report

Identify the trace format from the first decompressed records. Measure the trace with a
small script or the simulator's synthetic tools, and report:

- **Trace summary**: total accesses, distinct keys, whether events are key-only or weighted,
  and whether they carry timestamps.
- **Frequency**: how many keys account for 80% of accesses, and the distribution's shape
  (Zipfian, uniform, bimodal).
- **Recency**: the fraction of accesses that repeat a key seen within the last N accesses, and
  the distinct keys per sliding window.
- **Scans**: bursts of sequential unique keys.
- **Shifts**: whether the popular set changes over time, comparing the frequency rankings of
  the first and second halves.
- **Characterization**, with the measurements behind it: frequency-biased (LFU and TinyLFU do
  well), recency-biased (LRU, LIRS), mixed (W-TinyLFU, ARC), scan-heavy (S3-FIFO, 2Q), or
  shifting (the adaptive hill climber).
- **Recommended policies** and the reason for each, which you expect to win, and cache sizes
  at 10%, 25% and 50% of the working set. Use distinct keys for key-only traces and
  estimated working-set weight for weighted traces. State how you estimated the weight.
- **Quick validation results** from one single-size run, and a suggested `/sim-compare`
  invocation for the full analysis.

## Quick validation

Run one size with `simulator:run` (`simulator:simulate` sweeps several sizes):

```bash
./gradlew simulator:run -q \
  -Dcaffeine.simulator.files.paths.0="format:path" \
  -Dcaffeine.simulator.maximum-size=SIZE \
  -Dcaffeine.simulator.policies.0=product.Caffeine \
  -Dcaffeine.simulator.policies.1=opt.Clairvoyant \
  -Dcaffeine.simulator.policies.2=linked.Lru
```

Check that the replay processed events and the expected policies appear. On weighted
traces, use `sketch.WindowTinyLfu` in place of `opt.Clairvoyant`, which the simulator
silently skips. Some policies, such as `linked.Lru`, run once per admission filter.
`product.Caffeine` runs once per size.
