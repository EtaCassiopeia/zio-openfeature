------------------------------ MODULE TraceCov ------------------------------
(***************************************************************************)
(* Coverage only (harness/validate_traces.py).  Trace.tla's relation with  *)
(* each step tagged, and the full match reported as a violation of         *)
(* CovNotDone, so that TLC dumps the accepting behaviour it finds first    *)
(* (BFS: a shortest one, so every silent step in it is one some later     *)
(* label needs).  The verdict itself is Trace.cfg's POSTCONDITION          *)
(* TraceMatched; this module runs only on traces Trace.cfg accepted.      *)
(*                                                                         *)
(*   took   the base.tla actions the step is an instance of, plus the      *)
(*          branches the findings need ("<Action>.<branch>"); {} for a     *)
(*          check label or a recorded apply, which change no base var.     *)
(*   broke  the boundary invariants (base.tla:731-773) the state after the *)
(*          step violates.                                                  *)
(*                                                                         *)
(* Both are computed after TraceNext bound every primed variable, so each  *)
(* test below is a test on the step (s, s'), using base.tla's own          *)
(* definitions.  Neither variable is in the VIEW: the search is Trace.tla's.*)
(***************************************************************************)
EXTENDS Trace

VARIABLES took, broke

Tag(b, name) == IF b THEN {name} ELSE {}

Took ==
         Tag(\E d \in EmitBy, e \in EmitEvents : DelegateEmit(d, e), "DelegateEmit")
    \cup Tag(\E t \in dtasks : DelegateTask(t), "DelegateTask")
    \cup Tag(\E q \in mpq : MPEnqueue(q), "MPEnqueue")
    \cup Tag(\E q \in cbq : CBEnqueue(q), "CBEnqueue")
    \cup Tag(\E k \in 1..nl : LaneEmit(k), "LaneEmit")
    \cup Tag(\E t \in etasks : EmitterRun(t), "EmitterRun")
    \cup Tag(\E i \in inits : SdkInitCheck(i), "SdkInitCheck")
    \cup Tag(\E i \in irun : SdkInitReturnOk(i), "SdkInitReturnOk")
    \cup Tag(\E i \in irun : SdkInitReturnFail(i), "SdkInitReturnFail")
    \cup Tag(\E r \in ipub : SdkInitPublish(r), "SdkInitPublish")
    \cup Tag(\E w \in shuts : SdkShutRun(w), "SdkShutRun")
    \cup Tag(\E w \in W : EndCycleTarget(w), "EndCycleTarget")
    \cup Tag(\E w \in W : EndCycleXDrain(w), "EndCycleXDrain")
    \cup Tag(\E w \in W : EndCycleClose(w), "EndCycleClose")
    \cup Tag(\E w \in W : EndCycleDetach(w), "EndCycleDetach")
    \cup Tag(\E h \in htasks : BridgeCheck(h), "BridgeCheck")
    \cup Tag(\E h \in htasks : BridgeApply(h), "BridgeApply")
    \cup Tag(LibSwapStart, "LibSwapStart")
    \cup Tag(LibSkipOp, "LibSkipOp")
    \cup Tag(LibBind, "LibBind")
    \cup Tag(LibReclaim, "LibReclaim")
    \cup Tag(LibSettleOk, "LibSettleOk")
    \cup Tag(LibSettleFail, "LibSettleFail")
    \cup Tag(LibSettleTimeout, "LibSettleTimeout")
    \cup Tag(LibRollback, "LibRollback")
    \cup Tag(LibRollbackRefused, "LibRollbackRefused")
    \cup Tag(LibGateDown, "LibGateDown")
    \cup Tag(LibReconcileRead, "LibReconcileRead")
    \cup Tag(LibReconcileApply, "LibReconcileApply")
    \cup Tag(LibSwitchName, "LibSwitchName")
    \cup Tag(LibSwitchTo, "LibSwitchTo")
    \cup Tag(CBEvalFail, "CBEvalFail")
    \cup Tag(CBTimeout, "CBTimeout")
    \cup Tag(CBProbeOk, "CBProbeOk")
    \* Branches (Bug-Relevant Paths).
    \* D-7: the SDK skips initialize() because the new manager is no longer NOT_READY (ProviderRepository.java:257).
    \cup Tag(\E i \in inits : mst[i.m] /= "NOT_READY" /\ SdkInitCheck(i), "SdkInitCheck.skip")
    \* S3/S8: initialize() after a shutdown starts a new cycle and lane (ManagedProvider.scala:396-403).
    \cup Tag(\E i \in inits : mst[i.m] = "NOT_READY" /\ down[i.w] /\ SdkInitCheck(i), "SdkInitCheck.newCycle")
    \* A second shutdown() of a cycle already shut down: endCycle records nothing (ManagedProvider.scala:300).
    \cup Tag(\E w \in shuts : down[w] /\ SdkShutRun(w), "SdkShutRun.absorbed")
    \* D-1: the extras wrapper's one-shot shutdown (CachingProvider.scala:208-215, CircuitBreakerProvider.scala:242-248).
    \cup Tag(\E w \in W : cur[w] = "X" /\ ~xshut /\ EndCycleTarget(w), "EndCycleTarget.extras")
    \* D-8: endCycle's detach skipped because a new cycle started meanwhile (ManagedProvider.scala:322-324).
    \cup Tag(\E w \in W : ~(gen[w] = ecap[w].g /\ datt[w]) /\ EndCycleDetach(w), "EndCycleDetach.newCycle")
    \* D-2/Q1: the MP callback's identity check drops a replaced delegate's event (ManagedProvider.scala:419-432).
    \cup Tag(\E t \in dtasks : t.to \in W /\ cur[t.to] /= t.d /\ DelegateTask(t), "DelegateTask.replaced")
    \* D-1: an enqueue on a closed lane is dropped (OrderedEmitter.scala:45-49, :72-81).
    \cup Tag(\E q \in mpq : lst[lane[q.w]] = "closed" /\ MPEnqueue(q), "MPEnqueue.closed")
    \cup Tag(\E q \in cbq : q.fwd /\ lst[lane["X"]] = "closed" /\ CBEnqueue(q), "CBEnqueue.closed")
    \cup Tag(\E t \in dtasks : t.to = "X" /\ XKind = "cache" /\ lst[lane["X"]] = "closed" /\ DelegateTask(t),
             "DelegateTask.cacheClosed")
    \* D-4: the breaker withholds a READY it decided not to forward (CircuitBreakerProvider.scala:203).
    \cup Tag(\E q \in cbq : ~q.fwd /\ CBEnqueue(q), "CBEnqueue.withheld")
    \* The lane's emit returns FINISHED (no listener, no attachment) or is rejected (stopped executor).
    \cup Tag(\E k \in 1..nl : LaneEmit(k) /\ etasks' = etasks, "LaneEmit.dropped")
    \* Q2/S7: a write to a manager no slot holds (captured before a rebind).
    \cup Tag(\E t \in etasks : t.o \in W /\ t.m /= 0 /\ t.m /= slot /\ EmitterRun(t), "EmitterRun.orphanWrite")
    \* Q2: an attached emission whose handlers do not run because the slot holds another provider.
    \cup Tag(\E t \in etasks : t.o \in W /\ t.a /\ SlotProv /= t.o /\ EmitterRun(t), "EmitterRun.noHandlers")
    \* Q1/D-5: the bridge's identity guard drops an event named for another provider (EventBridge.scala:197-200).
    \cup Tag(\E h \in htasks : h.st = "new" /\ h.name /= nameRef /\ BridgeCheck(h), "BridgeCheck.dropped")
    \* An admitted handler's signal applied while the swap gate is up: dropped (ProviderStatusMachine.scala:76).
    \cup Tag(\E h \in htasks : h.st = "adm" /\ gate /\ h.ev.e /= "FATAL" /\ BridgeApply(h), "BridgeApply.gated")
    \* D-5: a FATAL applied as sent (EventBridge.scala:91-93).
    \cup Tag(\E h \in htasks : h.st = "adm" /\ h.ev.e = "FATAL" /\ BridgeApply(h), "BridgeApply.fatal")
    \* S7: the bind finds the wrapper still attached and reclaims it (bindReclaiming's first half).
    \cup Tag(LibBind /\ wl' = "bind", "LibBind.attached")
    \* Init window: a STALE that arrives while the attempt runs is enqueued for it (ManagedProvider.scala:427-429) ...
    \cup Tag(\E q \in mpq : q.ev.e = "STALE" /\ attempt[q.w] = "entered" /\ lst[lane[q.w]] = "open" /\ MPEnqueue(q),
             "MPEnqueue.staleForAttempt")
    \* ... its delivery completes the attempt's `stale` (OrderedEmitter.scala:47) ...
    \cup Tag(\E t \in etasks : t.o \in W /\ t.ev.k /= 0 /\ t.ev.k = lsn[t.o] /\ attempt[t.o] = "entered"
                              /\ EmitterRun(t), "EmitterRun.staleForAttempt")
    \* ... and the settle completes on it before the attempt's outcome (ProviderRegistration.scala:223-225).
    \cup Tag(LibSettleOk /\ attempt[inst] /= "ok", "LibSettleOk.stale")
    \* The SDK's READY/ERROR write and handlers once the wrapper returned, when the slot holds another wrapper.
    \cup Tag(\E r \in ipub : SlotProv /= r.w /\ SdkInitPublish(r), "SdkInitPublish.unbound")
    \* awaitWritten's bound: the attempt settled, the slot still NOT_READY (ProviderRegistration.scala:265-279).
    \cup Tag(LibSettleTimeout /\ SettledOk(inst), "LibSettleTimeout.unpublished")

Broken ==
         Tag(~WritesOnlyOwnManager, "WritesOnlyOwnManager")
    \cup Tag(~LaneFifo, "LaneFifo")
    \cup Tag(~NoStragglerAfterSwitch, "NoStragglerAfterSwitch")
    \cup Tag(~SwitchCarriesNoOldState, "SwitchCarriesNoOldState")
    \cup Tag(~NoDropWhileBound, "NoDropWhileBound")
    \cup Tag(~BreakerAgrees, "BreakerAgrees")
    \cup Tag(~NoStaleFatal, "NoStaleFatal")
    \cup Tag(~StatusFollowsSlotWhenQuiet, "StatusFollowsSlotWhenQuiet")
    \cup Tag(~InitNotSkipped, "InitNotSkipped")
    \cup Tag(~NoLostWrite, "NoLostWrite")
    \cup Tag(~NoOldCycleWrite, "NoOldCycleWrite")
    \cup Tag(~NoLaneWaitUnderWriteLock, "NoLaneWaitUnderWriteLock")
    \cup Tag(~SlotReflectsBound, "SlotReflectsBound")

CovInit == TraceInit /\ took = {} /\ broke = Broken

CovNext == TraceNext /\ took' = Took /\ broke' = Broken'

\* Violated exactly when every label has been consumed.
CovNotDone == l <= Len(TraceLog)

-----------------------------------------------------------------------------
(* Findings (Bug-Relevant Paths), for a finding's invariant Inv (base.tla:739-767):                               *)
(*   End_Inv   as an INVARIANT with NEXT CovNext: violated when some behaviour that consumes every label ends in a  *)
(*             state Inv rejects (the run is consistent with the finding);                                         *)
(*   Keep_Inv  as the NEXT with INVARIANT CovNotDone: when no behaviour that keeps Inv in every state consumes      *)
(*             every label, every behaviour that explains the run breaks Inv (the run forces the finding).         *)
(* Quiet-guarded invariants (SwitchCarriesNoOldState, BreakerAgrees, StatusFollowsSlotWhenQuiet) are kept by any    *)
(* behaviour that leaves a silent task pending, so a run rarely forces them; their End check is the one that says   *)
(* something.                                                                                                      *)

End_NoDropWhileBound == TraceEnd => NoDropWhileBound
End_NoStragglerAfterSwitch == TraceEnd => NoStragglerAfterSwitch
End_SwitchCarriesNoOldState == TraceEnd => SwitchCarriesNoOldState
End_BreakerAgrees == TraceEnd => BreakerAgrees
End_NoStaleFatal == TraceEnd => NoStaleFatal
End_StatusFollowsSlotWhenQuiet == TraceEnd => StatusFollowsSlotWhenQuiet
End_InitNotSkipped == TraceEnd => InitNotSkipped
End_NoLostWrite == TraceEnd => NoLostWrite
End_NoOldCycleWrite == TraceEnd => NoOldCycleWrite

Keep_NoDropWhileBound == CovNext /\ NoDropWhileBound'
Keep_NoStragglerAfterSwitch == CovNext /\ NoStragglerAfterSwitch'
Keep_SwitchCarriesNoOldState == CovNext /\ SwitchCarriesNoOldState'
Keep_BreakerAgrees == CovNext /\ BreakerAgrees'
Keep_NoStaleFatal == CovNext /\ NoStaleFatal'
Keep_StatusFollowsSlotWhenQuiet == CovNext /\ StatusFollowsSlotWhenQuiet'
Keep_InitNotSkipped == CovNext /\ InitNotSkipped'
Keep_NoLostWrite == CovNext /\ NoLostWrite'
Keep_NoOldCycleWrite == CovNext /\ NoOldCycleWrite'

=============================================================================
