------------------------------ MODULE Generate ------------------------------
(***************************************************************************)
(* Random behaviours of Caching, written out for the replay through the    *)
(* real CachingProvider (extras' CachingReplaySpec).                       *)
(*                                                                         *)
(* GNext is Next with every step labelled: the ghost `act` records the pc  *)
(* label the step ran from and the process that took it.  Caching itself   *)
(* is untouched.  generate.py runs TLC in generation mode on this module   *)
(* and checks that every process of the translation's Next is stepped      *)
(* here.                                                                   *)
(*                                                                         *)
(* The replay cannot split a joiner's wake-up once the call it shares has *)
(* finished: its thread runs on to its return, or to the delegate.  GNext  *)
(* restricts Next accordingly: while a joiner is in the middle of one,     *)
(* only the processes in the middle of one may step (Busy).  It also lets  *)
(* a waiter give up only before that call has finished.  This only removes *)
(* choices, so every behaviour generated is still a behaviour of Caching.  *)
(* The state is compared once Busy is empty (Settled).                     *)
(*                                                                         *)
(* Once every process is done, the step `Done` repeats, counting, so that  *)
(* every behaviour reaches Depth: TLC takes no stuttering step.            *)
(* Export writes each behaviour, once it                                   *)
(* reaches Depth, as one ndjson file of its states in order: every         *)
(* variable of the model plus `act`.  The file is named by the             *)
(* behaviour's number.                                                     *)
(***************************************************************************)
EXTENDS Caching, Json, TLC, Sequences

CONSTANTS
    OutDir,  \* the directory the behaviours are written to, absolute
    Depth    \* the number of states in each behaviour

VARIABLE act

GVars == << vars, act >>

Invalidators == {MaxCallers + k : k \in 1..MaxChanges}

Busy ==
    {c \in Callers : \/ pc[c] = "CShared"
                     \/ pc[c] = "CAwait" /\ promise[joined[c]] # NoExit}

Settled == Busy = {}

May(p) == Settled \/ p \in Busy

GInit == Init /\ act = [name |-> "Init"]

GNext ==
    \/ May(0) /\ Delegate /\ act' = [name |-> pc[0], p |-> 0]
    \/ \E self \in Invalidators : May(self) /\ Invalidator(self) /\ act' = [name |-> pc[self], p |-> self]
    \/ \E self \in Callers :
           /\ May(self)
           /\ Caller(self)
           /\ ~(pc[self] = "CAwait" /\ got'[self] = Cut /\ promise[joined[self]] # NoExit)
           /\ act' = [name |-> pc[self], p |-> self]
    \/ /\ Terminating
       /\ act.name = "Done" => act.n < Depth
       /\ act' = [name |-> "Done", n |-> IF act.name = "Done" THEN act.n + 1 ELSE 1]

GSpec == GInit /\ [][GNext]_GVars

\* The targets of targets.py: each is stated as if it could not happen, so that TLC's counterexample is a shortest
\* behaviour that does.  Each holds only once the state is settled, so that a target ends where the replay compares.
SettledInFlightNeverStale == Settled => InFlightNeverStale
\* A call whose entry was cleared finishes with an answer that would be kept, and does not put it back.
ClearedLookupNeverFinishes == Settled => ~(act.name = "CFinish" /\ era[act.p] < clears /\ got[act.p].res = "ok")
\* A cleared call finishes with a bad answer while the next caller's entry is pending, and leaves it there.
ClearedNeverBesideNext ==
    Settled => ~(/\ act.name = "CFinish" /\ era[act.p] < clears /\ got[act.p].res # "ok"
                 /\ entry.st = "pending")
\* A joiner held at the gate of its retry, with the retry's evaluation never taken.
JoinerNeverHeldForRetry == Settled => \A c \in Callers : pc[c] # "CRetryEval"
JoinerRetryNeverReturns == Settled => \A c \in Callers : ~(Returned(c) /\ joined[c] # 0 /\ ran[c])
KeptOkNeverHit == Settled => \A c \in Callers : ~(Returned(c) /\ ~ran[c] /\ joined[c] = 0 /\ got[c].res = "ok")
SoftNeverRemoved == Settled => \A c \in Callers : ~(Returned(c) /\ ran[c] /\ joined[c] = 0 /\ got[c].res = "soft")
OwnFailureNeverRemoved ==
    Settled => \A c \in Callers : ~(Returned(c) /\ ran[c] /\ joined[c] = 0 /\ got[c].res = "fail")
\* A caller misses while a joiner of a failed call is held at its retry.
RetryNeverMissedBeside ==
    Settled => \A c, d \in Callers : ~(c # d /\ pc[c] = "CRetryEval" /\ pc[d] = "CEval")
\* After a waiter gave up, the next caller still shares the call it had joined.
GivenUpNeverShared ==
    Settled => ~(/\ act.name = "CGet" /\ pc[act.p] = "CAwait"
                 /\ \E c \in Callers : got[c] = Cut /\ joined[c] = joined[act.p])

\* One state as it is written: every variable of the model and of this module.  generate.py checks that none is missing.
Written ==
    [pc |-> pc, pv |-> pv, entry |-> entry, promise |-> promise, clears |-> clears, invalidatedAt |-> invalidatedAt,
     floor |-> floor, era |-> era, ran |-> ran, joined |-> joined, got |-> got, act |-> act]

\* TLC evaluates this once on each state a walk reaches, before its next step.  Its register 1 holds the walk so far, and
\* the last state writes it out.  The behaviour's number comes from TLC's own count.  Both are why generate.py runs one
\* worker.
Export ==
    LET level == TLCGet("level") IN
    /\ TLCSet(1, IF level = 1 THEN << Written >> ELSE Append(SubSeq(TLCGet(1), 1, level - 1), Written))
    /\ level = Depth => ndJsonSerialize(OutDir \o "/" \o ToString(TLCGet("stats").traces) \o ".ndjson", TLCGet(1))
=============================================================================
