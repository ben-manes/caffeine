---
name: audit-feature-interaction
description: Analyze feature interaction pairs and triples for concurrent defects
context: fork
agent: auditor
disable-model-invocation: true
---

Analyze the cache for defects arising from multiple features operating
simultaneously on the same entry.

Can one feature act on a decision another feature has invalidated? For example,
can a refresh overwrite a newer mapping after the original entry expires?

If no findings remain, re-examine each priority pair below. Vary the order of the
competing operations. Identify what protects the resulting state and record any
unresolved interleavings.

Priority ranking:
1. **Refresh + expiration** (D+B) — ownership of the mapping when refresh completes
2. **Reference collection + any feature** (C+*) — value reference visibility
3. **Async completion + any feature** (F+*) — future lifecycle edge cases
4. **Eviction + weight change** (A+H) — counter drift during transitions

Features:
A. Eviction (size/weight limit exceeded)
B. Expiration (afterAccess, afterWrite, variable)
C. Reference collection (weak key, weak value, soft value GC)
D. Refresh (automatic reload)
E. Loading (CacheLoader / computeIfAbsent)
F. Async completion (CompletableFuture values)
G. Listener notification (removal listener, eviction listener)
H. Weight change (Weigher returning different weight for new value)

For each pair (A,B), (A,C), ..., (G,H) — 28 pairs total:

1. Can both features trigger simultaneously on the same entry?
2. If yes, construct the interleaving most likely to fail.
3. Trace step-by-step: correct processing? notifications? final state? cleanup?

After all pairs, identify highest-risk TRIPLE interactions:
- Eviction + expiration + listener exception
- Refresh + async completion + GC collection
- Weight change + eviction + compute

High-risk pairwise combinations:
- Eviction during refresh (entry evicted while refreshing)
- Expiration during compute (entry expires mid-computation)
- GC during async completion (future completes after weak ref collected)
- Weight change during eviction
- Listener exception during any other feature

For each defect: state the features involved, provide the interleaving,
state the incorrect behavior.
