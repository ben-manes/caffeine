---------------------------- MODULE DrainMachine ----------------------------
(*
The drain status machine of BoundedLocalCache under sequentially consistent memory.

Each action names the code it models:
  WReserve, WPublish
                afterWrite: MpscGrowableArrayQueue.offer claims a slot with a CAS on the producer
                index and then stores the element, two steps, so a consumer can meet a claimed
                slot that is not yet published. A full buffer fails the offer and the writer
                takes the inline assist (lock(); maintenance(task); unlock; reschedule).
  SawRead, SawSwitch
                scheduleAfterWrite: the opaque read, then one arm. A failed CAS re-reads.
  SdbRead1, SdbTryLock, SdbRead2, SdbSubmit, SdbUnlock
                scheduleDrainBuffers: the status read, tryLock (it barges and is never queued),
                the re-read under the lock, the blind PROCESSING_TO_IDLE store with
                executor.execute, and the unlock.
  LockTry, LockWait
                evictionLock.lock(): immediate when free, otherwise the thread is queued, which
                is what hasQueuedThreads() observes.
  MEnter, MDrain, MExit, MUnlock
                maintenance: the blind entry store; drainWriteBuffer, whose relaxedPoll stops
                at the first slot that is empty or claimed but unpublished without re-arming,
                and which re-arms only when it stops at its cap; a later budget can re-arm as
                well; the exit swap or REQUIRED store; the unlock.
  Rci           rescheduleCleanUpIfIncomplete: resubmits only on the common pool.
  PRun          PerformCleanupTask.run on an executor thread: returns when another thread waits
                for the lock, otherwise performCleanUp.
  ClDrain, ClEnd, ClUnlock
                clear(): lock, run the published prefix of the write buffer, reset a pending
                status to REQUIRED, unlock, reschedule. It runs no maintenance under its lock;
                a weak-key cache whose stragglers lost their keys calls cleanUp() in place of
                the reschedule, which a cleaner covers.
  LkUnlock      a thread that takes the lock and neither maintains nor resets (a control).
  Readers       a read that nudges: one scheduleDrainBuffers call from whatever status it finds
                (afterRead when the offer returns FULL, or a read that met an expired entry).

Policy.setMaximum, the fixed expirations' setExpiresAfter and the Policy snapshots take the lock
as a cleanUp thread does (lock, maintenance, unlock, reschedule), so a cleaner stands for them;
the snapshot's user function runs between MExit and MUnlock, where the model already lets every
other thread step.

Not modeled: weak memory (the accepted IDLE strand needs a store to lag a load), the pacer arm
of the reschedule, a rejecting or same-thread executor, reentrant maintenance, a throw inside
maintenance, the read buffer, and what a task does to the policy. MExit is one step: while
maintenance is not reentered the status can only be a PROCESSING state there, and the only
concurrent writer is the P2I -> P2R swap.

Quiescent is any state where no operation is in progress and no copy is queued, including a
writer between two writes, so each property is checked whenever activity stops.
  NoWedge       quiescent implies the status is IDLE or REQUIRED
  NoStrand      quiescent implies the status is not IDLE over a buffered task
  CommonDrains  quiescent on the common pool implies an empty buffer
On another executor a buffered task at quiescence implies REQUIRED (NoWedge and NoStrand), which
is the accepted debt that the next operation or pacer fire collects. Deadlock checking is on:
Finished is the only state allowed to have no successor, so a thread parked forever is an error.

These must pass (2 writers of 2 writes, 2 workers, a cleanUp, a clear, capacity 2):
  DrainMachine-common.cfg       7.3M states, about a minute
  DrainMachine-other.cfg        0.9M states; the executor is not the common pool
  DrainMachine-common-wide.cfg  adds a nudging read; 41M states, about six minutes on 3 workers
  DrainMachine-other-wide.cfg   5.6M states
So must these, which change the bounds of DrainMachine-common.cfg:
  DrainMachine-capacity-one.cfg         capacity 1; 5.1M states
  DrainMachine-three-writers.cfg        3 writers of 1 write; 2.4M states
  DrainMachine-production-capacity.cfg  capacity 2048 (WRITE_BUFFER_MAX on 14 CPUs); 6.0M states
Capacity 2 is the least that puts a published task behind a claimed slot.
These must fail, each restoring a defect the code guards against:
  DrainMachine-clear.cfg    clear() without its end-of-lock reset (NoWedge)
  DrainMachine-locker.cfg   a thread that queues on the lock without maintaining (NoWedge)
  DrainMachine-defer.cfg    a copy that defers to a lock holder, not only to a waiter (NoWedge)
  DrainMachine-norci.cfg    no reschedule after maintenance (CommonDrains)
  DrainMachine-norearm.cfg  a producer that does not schedule after publishing (NoStrand)
These are finite safety checks, with no fairness assumption; symmetry reduction is over writers
and workers.
*)
EXTENDS Integers, Sequences, FiniteSets, TLC

CONSTANTS Writers, Workers, Cleaners, Clearers, Lockers, Readers,
          NoThread,
          Task,         \* a published write-buffer task
          Writes,       \* writes per writer
          Capacity,     \* write buffer capacity
          Common,       \* TRUE when the executor is the common pool
          BugClear,     \* TRUE: clear() leaves a pending status as it found it
          BugNoRci,     \* TRUE: nothing reschedules after maintenance
          BugDeferAll,  \* TRUE: a copy defers whenever the lock is held, waiter or not
          BugNoRearm    \* TRUE: a producer returns after publishing without scheduling

IDLE == 0
REQUIRED == 1
P2I == 2
P2R == 3

\* q is the write buffer: a slot holds Task once published, or its producer while only claimed
VARIABLES status, owner, waiting, q, queued, pc, seen, left
vars == <<status, owner, waiting, q, queued, pc, seen, left>>

Threads == Writers \cup Workers \cup Cleaners \cup Clearers \cup Lockers \cup Readers

Symmetry == Permutations(Writers) \cup Permutations(Workers)

Goto(t, label) == pc' = [pc EXCEPT ![t] = label]
Forget(t) == seen' = [seen EXCEPT ![t] = IDLE]

Home(t) == IF t \in Writers THEN "w_idle"
           ELSE IF t \in Workers THEN "p_idle"
           ELSE "done"

AfterLock(t) == IF t \in Clearers THEN "cl_drain"
                ELSE IF t \in Lockers THEN "lk_unlock"
                ELSE "m_enter"

Start(t) == IF t \in Writers THEN "w_idle"
            ELSE IF t \in Workers THEN "p_idle"
            ELSE "init"

\* The number of leading published slots, which is all that a relaxedPoll loop can take
RECURSIVE Published(_)
Published(s) == IF s = << >> \/ Head(s) # Task THEN 0 ELSE 1 + Published(Tail(s))

Drop(s, n) == SubSeq(s, n + 1, Len(s))

Init == /\ status = IDLE
        /\ owner = NoThread
        /\ waiting = {}
        /\ q = << >>
        /\ queued = 0
        /\ pc = [t \in Threads |-> Start(t)]
        /\ seen = [t \in Threads |-> IDLE]
        /\ left = [w \in Writers |-> Writes]

\* A one-shot thread (cleanUp, clear, a nudging read, the control) that has not begun
Begin(t) ==
  /\ pc[t] = "init"
  /\ Goto(t, IF t \in Readers THEN "sdb_read1" ELSE "lock_try")
  /\ UNCHANGED <<status, owner, waiting, q, queued, seen, left>>

(* ---------------- afterWrite and scheduleAfterWrite ---------------- *)
WReserve(t) ==
  /\ t \in Writers /\ pc[t] = "w_idle" /\ left[t] > 0
  /\ left' = [left EXCEPT ![t] = left[t] - 1]
  /\ IF Len(q) < Capacity
       THEN q' = Append(q, t) /\ Goto(t, "w_publish")
       ELSE q' = q /\ Goto(t, "lock_try")
  /\ UNCHANGED <<status, owner, waiting, queued, seen>>

WPublish(t) ==
  /\ pc[t] = "w_publish"
  /\ q' = [i \in 1..Len(q) |-> IF q[i] = t THEN Task ELSE q[i]]
  /\ Goto(t, IF BugNoRearm THEN Home(t) ELSE "saw_read")
  /\ UNCHANGED <<status, owner, waiting, queued, seen, left>>

SawRead(t) ==
  /\ pc[t] = "saw_read"
  /\ seen' = [seen EXCEPT ![t] = status]
  /\ Goto(t, "saw_switch")
  /\ UNCHANGED <<status, owner, waiting, q, queued, left>>

SawSwitch(t) ==
  /\ pc[t] = "saw_switch"
  /\ \/ /\ seen[t] = IDLE /\ status = IDLE
        /\ status' = REQUIRED /\ Goto(t, "sdb_read1")
     \/ /\ seen[t] = IDLE /\ status # IDLE
        /\ UNCHANGED status /\ Goto(t, "saw_read")
     \/ /\ seen[t] = REQUIRED
        /\ UNCHANGED status /\ Goto(t, "sdb_read1")
     \/ /\ seen[t] = P2I /\ status = P2I
        /\ status' = P2R /\ Goto(t, Home(t))
     \/ /\ seen[t] = P2I /\ status # P2I
        /\ UNCHANGED status /\ Goto(t, "saw_read")
     \/ /\ seen[t] = P2R
        /\ UNCHANGED status /\ Goto(t, Home(t))
  /\ Forget(t)
  /\ UNCHANGED <<owner, waiting, q, queued, left>>

(* ---------------- scheduleDrainBuffers ---------------- *)
SdbRead1(t) ==
  /\ pc[t] = "sdb_read1"
  /\ Goto(t, IF status >= P2I THEN Home(t) ELSE "sdb_trylock")
  /\ UNCHANGED <<status, owner, waiting, q, queued, seen, left>>

SdbTryLock(t) ==
  /\ pc[t] = "sdb_trylock"
  /\ IF owner = NoThread
       THEN owner' = t /\ Goto(t, "sdb_read2")
       ELSE owner' = owner /\ Goto(t, Home(t))
  /\ UNCHANGED <<status, waiting, q, queued, seen, left>>

SdbRead2(t) ==
  /\ pc[t] = "sdb_read2"
  /\ Goto(t, IF status >= P2I THEN "sdb_unlock" ELSE "sdb_submit")
  /\ UNCHANGED <<status, owner, waiting, q, queued, seen, left>>

\* the blind store and executor.execute; a copy is unobservable until a worker runs it
SdbSubmit(t) ==
  /\ pc[t] = "sdb_submit"
  /\ status' = P2I
  /\ queued' = queued + 1
  /\ Goto(t, "sdb_unlock")
  /\ UNCHANGED <<owner, waiting, q, seen, left>>

SdbUnlock(t) ==
  /\ pc[t] = "sdb_unlock"
  /\ owner' = NoThread
  /\ Goto(t, Home(t))
  /\ UNCHANGED <<status, waiting, q, queued, seen, left>>

(* ---------------- evictionLock.lock() ---------------- *)
LockTry(t) ==
  /\ pc[t] = "lock_try"
  /\ IF owner = NoThread
       THEN owner' = t /\ Goto(t, AfterLock(t)) /\ UNCHANGED waiting
       ELSE waiting' = waiting \cup {t} /\ Goto(t, "lock_wait") /\ UNCHANGED owner
  /\ UNCHANGED <<status, q, queued, seen, left>>

LockWait(t) ==
  /\ pc[t] = "lock_wait"
  /\ owner = NoThread
  /\ owner' = t
  /\ waiting' = waiting \ {t}
  /\ Goto(t, AfterLock(t))
  /\ UNCHANGED <<status, q, queued, seen, left>>

(* ---------------- maintenance ---------------- *)
MEnter(t) ==
  /\ pc[t] = "m_enter"
  /\ status' = P2I
  /\ Goto(t, "m_drain")
  /\ UNCHANGED <<owner, waiting, q, queued, seen, left>>

\* drainWriteBuffer takes the published prefix, or stops at its cap and re-arms. Stopping at a
\* claimed slot does not re-arm. A budget spent by a later step of the cycle re-arms as well
MDrain(t) ==
  /\ pc[t] = "m_drain"
  /\ \E k \in 0..Published(q) :
       /\ q' = Drop(q, k)
       /\ IF k < Published(q) THEN status' = P2R ELSE status' \in {status, P2R}
  /\ Goto(t, "m_exit")
  /\ UNCHANGED <<owner, waiting, queued, seen, left>>

MExit(t) ==
  /\ pc[t] = "m_exit"
  /\ status' = IF status = P2I THEN IDLE ELSE REQUIRED
  /\ Goto(t, "m_unlock")
  /\ UNCHANGED <<owner, waiting, q, queued, seen, left>>

MUnlock(t) ==
  /\ pc[t] = "m_unlock"
  /\ owner' = NoThread
  /\ Goto(t, "rci")
  /\ UNCHANGED <<status, waiting, q, queued, seen, left>>

Rci(t) ==
  /\ pc[t] = "rci"
  /\ Goto(t, IF status = REQUIRED /\ Common /\ ~BugNoRci THEN "sdb_read1" ELSE Home(t))
  /\ UNCHANGED <<status, owner, waiting, q, queued, seen, left>>

(* ---------------- PerformCleanupTask ---------------- *)
PRun(t) ==
  /\ t \in Workers /\ pc[t] = "p_idle" /\ queued > 0
  /\ queued' = queued - 1
  /\ LET awaited == IF BugDeferAll THEN (waiting # {} \/ owner # NoThread) ELSE waiting # {}
     IN Goto(t, IF awaited THEN "p_idle" ELSE "lock_try")
  /\ UNCHANGED <<status, owner, waiting, q, seen, left>>

(* ---------------- clear() ---------------- *)
ClDrain(t) ==
  /\ pc[t] = "cl_drain"
  /\ q' = Drop(q, Published(q))
  /\ Goto(t, "cl_end")
  /\ UNCHANGED <<status, owner, waiting, queued, seen, left>>

ClEnd(t) ==
  /\ pc[t] = "cl_end"
  /\ status' = IF status >= P2I /\ ~BugClear THEN REQUIRED ELSE status
  /\ Goto(t, "cl_unlock")
  /\ UNCHANGED <<owner, waiting, q, queued, seen, left>>

ClUnlock(t) ==
  /\ pc[t] = "cl_unlock"
  /\ owner' = NoThread
  /\ Goto(t, "rci")
  /\ UNCHANGED <<status, waiting, q, queued, seen, left>>

(* ---------------- a lock taker that does nothing ---------------- *)
LkUnlock(t) ==
  /\ pc[t] = "lk_unlock"
  /\ owner' = NoThread
  /\ Goto(t, "done")
  /\ UNCHANGED <<status, waiting, q, queued, seen, left>>

Step(t) == \/ Begin(t)
           \/ WReserve(t) \/ WPublish(t) \/ SawRead(t) \/ SawSwitch(t)
           \/ SdbRead1(t) \/ SdbTryLock(t) \/ SdbRead2(t) \/ SdbSubmit(t) \/ SdbUnlock(t)
           \/ LockTry(t) \/ LockWait(t)
           \/ MEnter(t) \/ MDrain(t) \/ MExit(t) \/ MUnlock(t) \/ Rci(t)
           \/ PRun(t)
           \/ ClDrain(t) \/ ClEnd(t) \/ ClUnlock(t)
           \/ LkUnlock(t)

\* No operation is in progress and no copy is queued. A writer between two writes and a one-shot
\* thread that has not begun count as idle, so the properties hold whenever activity stops
Quiescent == /\ \A w \in Writers : pc[w] = "w_idle"
             /\ \A p \in Workers : pc[p] = "p_idle"
             /\ \A c \in Cleaners \cup Clearers \cup Lockers \cup Readers :
                  pc[c] \in {"init", "done"}
             /\ queued = 0
             /\ owner = NoThread
             /\ waiting = {}

\* Every thread has run to its end; the only state that may have no successor
Finished == /\ Quiescent
            /\ \A w \in Writers : left[w] = 0
            /\ \A c \in Cleaners \cup Clearers \cup Lockers \cup Readers : pc[c] = "done"

Next == \/ \E t \in Threads : Step(t)
        \/ Finished /\ UNCHANGED vars

Spec == Init /\ [][Next]_vars

TypeOK == /\ status \in 0..3
          /\ owner \in Threads \cup {NoThread}
          /\ waiting \subseteq Threads
          /\ Len(q) <= Capacity
          /\ queued \in Nat

\* A PROCESSING state is held only while a maintainer or a queued copy owes the exit
NoWedge == Quiescent => status \in {IDLE, REQUIRED}

\* The machine never settles IDLE over a buffered task
NoStrand == Quiescent => ~(status = IDLE /\ Len(q) > 0)

\* On the common pool the reschedule drains whatever a cycle left behind
CommonDrains == (Quiescent /\ Common) => Len(q) = 0
=============================================================================
