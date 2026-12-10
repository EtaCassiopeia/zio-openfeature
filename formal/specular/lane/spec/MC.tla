--------------------------------- MODULE MC ---------------------------------
(***************************************************************************)
(* Model checking wrapper for base.tla (modeling-brief.md Sec. 6.1).       *)
(*                                                                         *)
(* base.tla bounds the delegates' emissions (MaxEmit) and the breaker's     *)
(* evaluation outcomes (MaxEval) itself, so that base.cfg is finite.  This *)
(* wrapper bounds the two remaining fault injections with per-action       *)
(* counters: a delegate's initialize() throwing (SdkInitReturnFail) and a  *)
(* settle's deadline elapsing before the attempt ended (LibSettleTimeout). *)
(* Reactive and library steps pass through unbounded.                     *)
(***************************************************************************)
EXTENDS base

CONSTANTS
    InitFailLimit,   \* initialize() calls that throw
    TimeoutLimit     \* settles whose deadline elapses

VARIABLE fc          \* fault counters

mcVars == <<vars, fc>>

MCInit == Init /\ fc = [initFail |-> 0, timeout |-> 0]

MCSdkInitReturnFail(i) ==
    /\ fc.initFail < InitFailLimit
    /\ SdkInitReturnFail(i)
    /\ fc' = [fc EXCEPT !.initFail = @ + 1]

MCLibSettleTimeout ==
    /\ fc.timeout < TimeoutLimit
    /\ LibSettleTimeout
    /\ fc' = [fc EXCEPT !.timeout = @ + 1]

\* Emissions and breaker outcomes are budgeted in base (emits, evals).
MCFreeFaults ==
    \/ \E d \in EmitBy, e \in EmitEvents : DelegateEmit(d, e)
    \/ CBEvalFail \/ CBTimeout \/ CBProbeOk

MCNext ==
    \/ (EnvNext \/ LibNext \/ MCFreeFaults \/ Done) /\ UNCHANGED fc
    \/ \E i \in irun : MCSdkInitReturnFail(i)
    \/ MCLibSettleTimeout

MCSpec == MCInit /\ [][MCNext]_mcVars

\* The fault counters are bookkeeping: two states that differ only in them behave alike for the invariants.
MCView == vars

=============================================================================
