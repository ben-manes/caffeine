----------------------------- MODULE AsyncExpiry -----------------------------
(*
The expiration scans of a bounded async cache, over the states of an entry's future.

Each action names the code it models:
  PutInFlight  AsyncCache.put of an incomplete future. expirationTimeFor dates the node
               now + Async.ASYNC_EXPIRY, so it never expires while in flight.
  PutValue     AsyncCache.put of a completed value.
  Complete     The future completes with a value, or fails or yields null. The cache's
               handler is a dependent stage, and CompletableFuture runs dependents newest
               first, so a stage that a caller chained after the put runs before the handler
               and can run maintenance in between.
  Handle       LocalAsyncCache.handleCompletion. A value is finalized by a quiet replace that
               dates the node now, and a material update queues an UpdateTask that reorders
               it; a failure or null removes the entry. fillProxies makes the same transition
               for a getAll proxy that its caller completed early, once the bulk load ends.
  Tick         The ticker advances.
  Maintenance  Drains the write buffer (the reorders), then runs expireAfterAccessEntries or
               expireAfterWriteEntries. Pending reorders may run in any order, since handlers
               mutate timestamps before publishing their UpdateTasks to the write buffer.

isComputingAsync is !Async.isReady: an incomplete, failed or null future counts as computing,
and a ready value does not, though its node keeps the sentinel until Handle.

Reaped is the delayed reaping that design-decisions.md (Expiration) accepts: after a scan, an
expired entry remains only behind a live entry with a real deadline.

Maintenance is one atomic action. In the absence of concurrent changes and re-entrant callbacks,
the snapshot walk below matches the code's restart from the deque head after an eviction: any
rotated nodes are behind the captured last node, so the head is the next unvisited snapshot node.
This covers a completion before or after a whole scan, not completion interleaved within it.

Not modeled: reads and their lossy reorders (a deferral that Reaped allows), the expiration
budget, re-entrant callbacks (ReentrancyFuzzer searches those), replacement of present mappings,
refresh registration, variable expiration, a duration changed through Policy, callback failures,
or concurrent metadata changes during a scan. Without reads or a changing Duration an unfinalized
entry keeps its sentinel, so Handle always finalizes, and the spec cannot reach a finalization
that finds its entry expired. Clock arithmetic is unbounded integer arithmetic; the configs keep
MaxTime below ASYNC - MAXEXP so the sentinel remains recognizable throughout the run.

AsyncExpiry-access.cfg and AsyncExpiry-write.cfg check 3 keys, MaxTime 3 and Duration 2.
The -clock configs widen MaxTime to 5 and Duration to 3; the -wide configs also use 4 keys.
These checks must pass. The -2035 configs restore the scans before #2035's fix and must fail.
All key bounds are below the source's EXPIRATION_THRESHOLD of 1000, so the omitted budget
cannot truncate a modeled scan. These are finite safety checks, with no fairness assumption.
*)
EXTENDS Integers, Sequences, FiniteSets

CONSTANTS Keys,      \* a small set of keys
          Duration,  \* expiresAfterAccessNanos or expiresAfterWriteNanos
          MaxTime,   \* the clock's bound
          Order,     \* "access" or "write": the scan that maintenance runs
          Bug2035    \* TRUE drops the scans' sentinel check, as before #2035's fix

ASYNC == 100   \* Async.ASYNC_EXPIRY, far beyond any clock reading
MAXEXP == 50   \* BoundedLocalCache.MAXIMUM_EXPIRY, between real deadlines and ASYNC

VARIABLES now, deque, ts, state, reorder, scanned
vars == <<now, deque, ts, state, reorder, scanned>>

\* inflight:  the future is incomplete
\* unhandled: done with a value, not yet finalized (the timestamp is still the sentinel)
\* failed:    done exceptionally or with null, not yet removed
\* settled:   a value with a real timestamp
States == {"absent", "inflight", "unhandled", "failed", "settled"}

TypeOK == /\ now \in 0..MaxTime
          /\ state \in [Keys -> States]
          /\ reorder \subseteq Keys

Present == {k \in Keys : state[k] # "absent"}
Computing(k) == state[k] \in {"inflight", "failed"}
Expired(k) == (now - ts[k]) >= Duration

Remove(d, k) == SelectSeq(d, LAMBDA x : x # k)
MoveToBack(d, k) == Append(Remove(d, k), k)

\* UpdateTasks reorder in queue publication order, which need not match deque or Handle order.
RECURSIVE Reorderings(_)
Reorderings(pending) ==
  IF pending = {} THEN {<< >>}
  ELSE UNION { {Append(s, k) : s \in Reorderings(pending \ {k})} : k \in pending }

Init == /\ now = 0
        /\ deque = << >>
        /\ ts = [k \in Keys |-> 0]
        /\ state = [k \in Keys |-> "absent"]
        /\ reorder = {}
        /\ scanned = FALSE

PutInFlight(k) ==
  /\ state[k] = "absent"
  /\ state' = [state EXCEPT ![k] = "inflight"]
  /\ ts' = [ts EXCEPT ![k] = now + ASYNC]
  /\ deque' = Append(deque, k)
  /\ UNCHANGED <<now, reorder>>
  /\ scanned' = FALSE

PutValue(k) ==
  /\ state[k] = "absent"
  /\ state' = [state EXCEPT ![k] = "settled"]
  /\ ts' = [ts EXCEPT ![k] = now]
  /\ deque' = Append(deque, k)
  /\ UNCHANGED <<now, reorder>>
  /\ scanned' = FALSE

Complete(k) ==
  /\ state[k] = "inflight"
  /\ \E ok \in BOOLEAN : state' = [state EXCEPT ![k] = IF ok THEN "unhandled" ELSE "failed"]
  /\ UNCHANGED <<now, deque, ts, reorder>>
  /\ scanned' = FALSE

Handle(k) ==
  \/ /\ state[k] = "unhandled"
     /\ state' = [state EXCEPT ![k] = "settled"]
     /\ ts' = [ts EXCEPT ![k] = now]
     /\ \E material \in BOOLEAN : reorder' = IF material THEN reorder \cup {k} ELSE reorder
     /\ UNCHANGED <<now, deque>>
     /\ scanned' = FALSE
  \/ /\ state[k] = "failed"
     /\ state' = [state EXCEPT ![k] = "absent"]
     /\ deque' = Remove(deque, k)
     /\ reorder' = reorder \ {k}
     /\ UNCHANGED <<now, ts>>
     /\ scanned' = FALSE

Tick ==
  /\ now < MaxTime
  /\ now' = now + 1
  /\ UNCHANGED <<deque, ts, state, reorder>>
  /\ scanned' = FALSE

\* The scans' isAsync && ((time - now) > MAXIMUM_EXPIRY)
Sentinel(k) == ~Bug2035 /\ ((ts[k] - now) > MAXEXP)

\* expireAfterAccessEntries, walking the snapshot s from the head to the captured last
RECURSIVE ScanAccess(_, _, _)
ScanAccess(s, d, gone) ==
  IF s = << >> THEN [d |-> d, gone |-> gone]
  ELSE LET k == Head(s) IN
    IF (now - ts[k]) < Duration
      THEN IF Computing(k) \/ Sentinel(k)
             THEN ScanAccess(Tail(s), MoveToBack(d, k), gone)
             ELSE [d |-> d, gone |-> gone]
      ELSE ScanAccess(Tail(s), Remove(d, k), gone \cup {k})

\* expireAfterWriteEntries, with its stale-position rotation; next is null at the captured last
RECURSIVE ScanWrite(_, _, _, _)
ScanWrite(s, d, gone, last) ==
  IF s = << >> THEN [d |-> d, gone |-> gone]
  ELSE LET k == Head(s)
           stale == /\ Len(s) > 1
                    /\ (ts[last] - ts[k]) < 0
                    /\ (now - ts[Head(Tail(s))]) >= Duration
       IN IF (now - ts[k]) < Duration
            THEN IF stale \/ Computing(k) \/ Sentinel(k)
                   THEN ScanWrite(Tail(s), MoveToBack(d, k), gone, last)
                   ELSE [d |-> d, gone |-> gone]
            ELSE ScanWrite(Tail(s), Remove(d, k), gone \cup {k}, last)

Maintenance ==
  \E updates \in Reorderings(reorder) :
  LET d1 == SelectSeq(deque, LAMBDA x : x \notin reorder) \o updates
      r == IF d1 = << >> THEN [d |-> d1, gone |-> {}]
           ELSE IF Order = "access" THEN ScanAccess(d1, d1, {})
           ELSE ScanWrite(d1, d1, {}, d1[Len(d1)])
  IN /\ deque' = r.d
     /\ state' = [k \in Keys |-> IF k \in r.gone THEN "absent" ELSE state[k]]
     /\ reorder' = {}
     /\ scanned' = TRUE
     /\ UNCHANGED <<now, ts>>

Next == \/ \E k \in Keys : PutInFlight(k) \/ PutValue(k) \/ Complete(k) \/ Handle(k)
        \/ Tick
        \/ Maintenance

Spec == Init /\ [][Next]_vars

Index(k) == CHOOSE i \in 1..Len(deque) : deque[i] = k

\* After a scan, an expired entry remains only behind a live entry with a real deadline
Reaped ==
  scanned => \A k \in Present :
    Expired(k) => \E i \in 1..(Index(k) - 1) :
      state[deque[i]] = "settled" /\ ~Expired(deque[i])

\* The deque holds exactly the present keys, once each
Consistent == /\ Len(deque) = Cardinality(Present)
              /\ \A k \in Present : \E i \in 1..Len(deque) : deque[i] = k
=============================================================================
