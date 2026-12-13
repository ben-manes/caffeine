---
name: audit-iteration
description: Analyze concurrent iteration and view consistency guarantees
context: fork
agent: auditor
disable-model-invocation: true
---

Analyze the concurrent iteration and view behavior of the cache.

Can a concurrent change between selecting an entry and returning it expose a
key-value pair that never existed? Judge each observation against the view's
documented consistency guarantee.

If no findings remain, revisit expired-but-present entries and retired or dead
nodes. Trace what a caller can observe when the state changes during traversal
and explain which outcomes the contract permits.

View operations to analyze:
- asMap().entrySet/keySet/values() iteration
- asMap().forEach()
- asMap().size()
- asMap().containsValue()
- Snapshot operations (policy().eviction().hottest/coldest)

For each:
1. What consistency guarantee? (Snapshot? Weakly consistent? Sequentially consistent?)
2. Can iteration observe:
   - A retired or dead node?
   - An entry whose key/value has been garbage collected?
   - An expired but not-yet-cleaned-up entry?
   - A node with inconsistent key/value (key from one version, value from another)?
3. Can concurrent put/remove/compute cause the iterator to:
   - Skip an entry that existed for the entire iteration?
   - Return the same entry twice?
   - Throw ConcurrentModificationException?
4. Does wrapping ConcurrentHashMap iterators introduce issues CHM wouldn't have?

For each issue: construct a concrete interleaving and state whether it violates
the documented contract or is expected weakly-consistent behavior.
