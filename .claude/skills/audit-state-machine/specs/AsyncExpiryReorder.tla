------------------------- MODULE AsyncExpiryReorder -------------------------
(*
An ordering control for AsyncExpiry.Maintenance, with two completed entries and two
pending finalization tasks. Java can publish B's task before A's, so a single drain
must be able to reverse the initial deque [A, B]. This isolates task ordering; it
models no concurrent scan, replacement, clock advancement, or progress property.

The reachability config must violate NotReversed and emit a two-state trace.
The legacy config restores the former deque-order projection and must pass that
same invariant. This control is distinct from the #2035 controls, which exercise
the sentinel predicate rather than pending task order.
*)
EXTENDS AsyncExpiry
CONSTANTS First, Second, LegacyProjection

OrderInit == /\ now = 0
             /\ deque = <<First, Second>>
             /\ ts = [k \in Keys |-> 0]
             /\ state = [k \in Keys |-> "settled"]
             /\ reorder = Keys
             /\ scanned = FALSE

LegacyMaintenance ==
  LET d1 == SelectSeq(deque, LAMBDA x : x \notin reorder)
              \o SelectSeq(deque, LAMBDA x : x \in reorder)
      r == IF Order = "access" THEN ScanAccess(d1, d1, {})
           ELSE ScanWrite(d1, d1, {}, d1[Len(d1)])
  IN /\ deque' = r.d
     /\ state' = [k \in Keys |-> IF k \in r.gone THEN "absent" ELSE state[k]]
     /\ reorder' = {}
     /\ scanned' = TRUE
     /\ UNCHANGED <<now, ts>>

OrderNext == IF LegacyProjection THEN LegacyMaintenance ELSE Maintenance
OrderSpec == OrderInit /\ [][OrderNext]_vars
NotReversed == deque # <<Second, First>>
=============================================================================
