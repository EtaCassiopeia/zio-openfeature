--------------------------------- MODULE MC ---------------------------------
(***************************************************************************)
(* Model checking wrapper for base.tla (modeling-brief.md, 6.1).           *)
(*                                                                         *)
(* base.tla already bounds how many evaluations, emissions, changes,       *)
(* direct invalidations, shutdown() and initialize() calls there are.      *)
(* This module bounds what the environment may add at any step: an entry   *)
(* expiring, an entry evicted, a joiner's thread interrupted, and a        *)
(* delegate call that does not end well.  Each has its own counter,        *)
(* checked and raised in the same step.  Everything else is unbounded.     *)
(***************************************************************************)
EXTENDS base

CONSTANTS
    ExpireLimit,     \* entries whose ttl passes
    EvictLimit,      \* entries zio-cache evicts, pending or complete
    InterruptLimit,  \* joiners whose thread is interrupted
    BadLimit,        \* delegate calls that throw ("fail") or answer with an error code or DEFAULT ("soft")
    BadResults       \* which of the two: a subset of {"soft", "fail"}

VARIABLE fc          \* the counters

mcVars == <<vars, fc>>

MCInit == Init /\ fc = [expire |-> 0, evict |-> 0, interrupt |-> 0, bad |-> 0]

MCExpire(k) == fc.expire < ExpireLimit /\ Expire(k) /\ fc' = [fc EXCEPT !.expire = @ + 1]
MCEvict(k) == fc.evict < EvictLimit /\ Evict(k) /\ fc' = [fc EXCEPT !.evict = @ + 1]
MCInterrupted(c) == fc.interrupt < InterruptLimit /\ CInterrupted(c) /\ fc' = [fc EXCEPT !.interrupt = @ + 1]
MCBadCall(c) ==
    /\ fc.bad < BadLimit
    /\ \E r \in BadResults : CEval(c, r) \/ CRetryEval(c, r)
    /\ fc' = [fc EXCEPT !.bad = @ + 1]
MCGoodCall(c) == (CEval(c, "ok") \/ CRetryEval(c, "ok")) /\ UNCHANGED fc

\* A caller's own steps, with the delegate's outcome counted.
MCCallerStep(c) ==
    \/ (CStart(c) \/ CGet(c) \/ CExpired(c) \/ CWrite(c) \/ CAwait(c) \/ CTail(c) \/ CRetry(c)) /\ UNCHANGED fc
    \/ MCGoodCall(c)
    \/ MCBadCall(c)

MCNext ==
    \/ /\ \/ Change
          \/ \E e \in Emits : (\E kind \in EmitKinds : DelegateEmit(e, kind)) \/ CallbackStep(e)
          \/ LaneSend
          \/ \E d \in Directs : DirectStep(d)
          \/ \E s \in Stoppers : StopStep(s)
          \/ \E i \in Initers : InitStep(i)
          \/ Done
       /\ UNCHANGED fc
    \/ \E c \in Callers : MCCallerStep(c) \/ MCInterrupted(c)
    \/ \E k \in Epochs : MCExpire(k) \/ MCEvict(k)

MCSpec == MCInit /\ [][MCNext]_mcVars

\* The callers are interchangeable, and so are the direct calls and the shutdown() calls.
Symmetry == Permutations(Callers) \cup Permutations(Directs) \cup Permutations(Stoppers)

\* Liveness.  Weak fairness per thread: an evaluation runs on its caller's thread (CachingProvider.scala:327-331), a
\* callback on a thread of the delegate's emitter pool (EventProvider.java:109), the lane on its own thread
\* (OrderedEmitter.scala:102), shutdown() and initialize() on their callers'.  That a delegate call ends is part of
\* CallerStep, StopStep and InitStep.  No fairness for expiry, eviction, interrupts, changes and emissions.
MCFairness ==
    /\ \A c \in Callers : WF_mcVars(MCCallerStep(c))
    /\ \A e \in Emits : WF_mcVars(CallbackStep(e) /\ UNCHANGED fc)
    /\ WF_mcVars(LaneSend /\ UNCHANGED fc)
    /\ \A d \in Directs : WF_mcVars(DirectStep(d) /\ UNCHANGED fc)
    /\ \A s \in Stoppers : WF_mcVars(StopStep(s) /\ UNCHANGED fc)
    /\ \A i \in Initers : WF_mcVars(InitStep(i) /\ UNCHANGED fc)
LiveSpec == MCSpec /\ MCFairness
=============================================================================
