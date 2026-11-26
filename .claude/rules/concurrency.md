---
paths:
  - "caffeine/src/main/java/**"
  - "caffeine/src/test/java/**"
  - "caffeine/src/frayTest/java/**"
  - "caffeine/src/lincheckTest/java/**"
  - "caffeine/src/jcstress/java/**"
---

# Concurrency Conventions

- Most node field access uses VarHandle access modes (key, value, accessTime, writeTime) — check acquire/release/opaque carefully. weight, policyWeight, and metadata are plain non-volatile fields, read and written directly.
  `metadata` is a bag of bits the eviction policy owns: the low `QUEUE_BITS` are the queue type
  and a weighted node uses the remaining 30 bits for the high portion of its signed 62-bit policy
  weight. `getPolicyWeight` and `setQueueType` both touch it and require the lock.
- synchronized(node) is used for node-level mutations; evictionLock for policy state
- Lock ordering must be: evictionLock → CHM bin lock → synchronized(node)
- Read buffer drops are benign (affects eviction quality, not correctness)
- Write buffer tasks are never lost: an offer failure falls back to inline maintenance, and a drain
  that passes over an unpublished slot (`relaxedPoll`) is re-armed by that producer's
  `scheduleAfterWrite`, unless a weak-memory interleaving defeats the re-arm, when the task waits
  for the next write, `cleanUp`, or a read that fills a stripe
- The drain status state machine (IDLE → REQUIRED → PROCESSING_TO_IDLE/PROCESSING_TO_REQUIRED) ensures single-threaded maintenance
- Node state encoding: alive (in the map and policy), retired (awaiting policy removal, and still
  mapped until its removal's computation returns), dead (removed from both). A lock-free read can
  find a retired node, so one that returns a value or presence checks `isAlive()`, as the
  iterators do. Reference collection is orthogonal: an alive node can read a null weak key or
  weak/soft value, which readers treat as collected
